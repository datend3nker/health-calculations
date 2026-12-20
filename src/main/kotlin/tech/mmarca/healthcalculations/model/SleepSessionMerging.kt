package tech.mmarca.healthcalculations.model

import java.time.Duration
import java.time.Instant
import java.util.Base64

private const val MERGED_SLEEP_SESSION_ID_PREFIX = "merged:"
private const val MERGED_SLEEP_SESSION_ID_SEPARATOR = "."
private const val DUPLICATE_SLEEP_OVERLAP_RATIO = 0.85
// App heuristic: a duplicate spanning under three quarters of the other is a partial night.
private const val PARTIAL_NIGHT_SPAN_RATIO = 0.75
// Short quiet wake/no-data gaps keep one night together.
private val DEFAULT_SLEEP_SESSION_MERGE_GAP: Duration = Duration.ofMinutes(60)

/**
 * Merges the sessions of one person's sleep: the same source's sessions a short gap apart become one,
 * and a night two sources both wrote stands once.
 *
 * [preferredSources] is the user's choice of source (the several package names one app can write
 * under are one choice). When a preferred source's session and another source's overlap as a
 * duplicate, the preferred one stands however long or rich the other is, and nothing of the other
 * fills a stretch the preferred session marks awake. Sessions of other sources that overlap no
 * preferred session stay, so a night the preferred source missed, or a nap, is still counted. Empty
 * (the default) is the automatic choice: the richest session wins.
 *
 * [preferredSourcesAt], when given, chooses per night instead: it is asked, for two overlapping
 * sessions, with the later of their end times (the night's wake-up) and answers that night's
 * preferred sources, so one night can follow another source than the rest. It replaces
 * [preferredSources]. Null (the default) leaves every night to [preferredSources].
 */
fun mergeSleepSessions(
    sessions: List<SleepData>,
    maxGap: Duration = DEFAULT_SLEEP_SESSION_MERGE_GAP,
    preferredSources: Set<String> = emptySet(),
    preferredSourcesAt: ((nightEnd: java.time.Instant) -> Set<String>)? = null,
): List<SleepData> {
    if (sessions.size < 2) return sessions.sortedByDescending { it.endTime }

    // Per source: another source's session starting between two of a source's segments must not
    // keep them apart (OpenWatch 23:36-03:00 and 03:20-07:30 around a Samsung 00:30-04:00).
    val groups = sessions.groupBy { it.source }.toSortedMap().values.flatMap { bySource ->
        val sourceGroups = mutableListOf<List<SleepData>>()
        val currentGroup = mutableListOf<SleepData>()
        bySource
            .sortedWith(compareBy<SleepData> { it.startTime }.thenBy { it.endTime })
            .forEach { session ->
                val currentEnd = currentGroup.maxOfOrNull { it.endTime }
                if (
                    currentGroup.isEmpty() ||
                    (currentEnd != null && shouldMergeSleepSessions(currentGroup, currentEnd, session, maxGap))
                ) {
                    currentGroup += session
                } else {
                    sourceGroups += currentGroup.toList()
                    currentGroup.clear()
                    currentGroup += session
                }
            }
        if (currentGroup.isNotEmpty()) sourceGroups += currentGroup.toList()
        sourceGroups
    }

    return groups
        .map { group -> group.toMergedSleepSession(maxGap) }
        .deduplicateOverlappingSleepSessions(preferredSources, preferredSourcesAt)
        .sortedWith(compareByDescending<SleepData> { it.endTime }.thenByDescending { it.startTime }.thenBy { it.source })
}

fun mergedSleepSessionComponentIds(id: String): List<String>? {
    if (!id.startsWith(MERGED_SLEEP_SESSION_ID_PREFIX)) return null
    val encodedIds = id
        .removePrefix(MERGED_SLEEP_SESSION_ID_PREFIX)
        .split(MERGED_SLEEP_SESSION_ID_SEPARATOR)
        .filter { it.isNotBlank() }

    if (encodedIds.isEmpty()) return null

    return runCatching {
        encodedIds.map { encodedId ->
            String(Base64.getUrlDecoder().decode(encodedId), Charsets.UTF_8)
        }
    }.getOrNull()
}

private fun shouldMergeSleepSessions(
    currentGroup: List<SleepData>,
    currentEnd: Instant,
    nextSession: SleepData,
    maxGap: Duration,
): Boolean {
    val source = currentGroup.firstOrNull()?.source ?: return false
    if (nextSession.source != source) return false

    val gap = Duration.between(currentEnd, nextSession.startTime)
    return gap <= maxGap
}

private fun List<SleepData>.toMergedSleepSession(maxGap: Duration): SleepData {
    if (size == 1) return single().copy(stages = single().stages.sortedBy { it.startTime })

    val ordered = sortedWith(compareBy<SleepData> { it.startTime }.thenBy { it.endTime })
    val first = ordered.first()
    val last = ordered.maxBy { it.endTime }
    val startTime = first.startTime
    val endTime = last.endTime
    val distinctSources = ordered.map { it.source }.distinct()
    val stages = mergedSleepStages(ordered, maxGap)

    return SleepData(
        id = mergedSleepSessionId(ordered.map { it.id }),
        startTime = startTime,
        endTime = endTime,
        // From the resolved stages, never a sum of the parts: overlapping same-source
        // records would count the overlap twice.
        durationMs = sleepDurationMsFromStages(stages, fallbackDurationMs = sleepSessionsUnionMs(ordered)),
        source = distinctSources.singleOrNull() ?: first.source,
        title = ordered
            .mapNotNull { session -> session.title?.takeIf { it.isNotBlank() } }
            .distinct()
            .singleOrNull() ?: first.title,
        notes = ordered
            .mapNotNull { session -> session.notes?.takeIf { it.isNotBlank() } }
            .distinct()
            .singleOrNull(),
        startZoneOffset = first.startZoneOffset,
        endZoneOffset = last.endZoneOffset,
        lastModifiedTime = ordered.mapNotNull { it.lastModifiedTime }.maxOrNull(),
        clientRecordId = null,
        clientRecordVersion = null,
        recordingMethod = ordered.mapNotNull { it.recordingMethod }.distinct().singleOrNull(),
        device = ordered.mapNotNull { it.device }.distinct().singleOrNull(),
        stages = stages,
    )
}

private fun List<SleepData>.deduplicateOverlappingSleepSessions(
    preferredSources: Set<String>,
    preferredSourcesAt: ((java.time.Instant) -> Set<String>)?,
): List<SleepData> {
    if (size < 2) return this

    var current = this
    // A winner that took over a slot may now duplicate another survivor: go until nothing changes.
    while (true) {
        val kept = mutableListOf<SleepData>()
        current
            .sortedWith(compareBy<SleepData> { it.startTime }.thenBy { it.endTime }.thenBy { it.source })
            .forEach { session ->
                val duplicateIndex = kept.indexOfFirst { existing -> existing.isDuplicateSleepSession(session) }
                if (duplicateIndex == -1) {
                    kept += session
                } else {
                    kept[duplicateIndex] = richerSleepSession(
                        kept[duplicateIndex],
                        session,
                        preferredSourcesAt?.invoke(maxOf(kept[duplicateIndex].endTime, session.endTime)) ?: preferredSources,
                    )
                }
            }
        if (kept.size == current.size) return kept
        current = kept
    }
}

private fun SleepData.isDuplicateSleepSession(other: SleepData): Boolean {
    if (source == other.source) return false

    val shorterDuration = minOf(durationMs.coerceAtLeast(0L), other.durationMs.coerceAtLeast(0L))
    if (shorterDuration <= 0L) return false

    val overlapMs = minOf(endTime.toEpochMilli(), other.endTime.toEpochMilli()) -
        maxOf(startTime.toEpochMilli(), other.startTime.toEpochMilli())
    if (overlapMs <= 0L) return false

    // A high overlap of the shorter session is enough: a phone session swallowed
    // by a watch session is the same night twice.
    return overlapMs / shorterDuration.toDouble() >= DUPLICATE_SLEEP_OVERLAP_RATIO
}

/**
 * The one of two apps' sessions for a night that stands for it. A session spanning under
 * [PARTIAL_NIGHT_SPAN_RATIO] of the other's time in bed is part of the night, such as an
 * estimate written before the night was over, and gives way however many stages it holds.
 * Between sessions that each cover the night, the richer one wins: a hypnogram over a span.
 * The spans, not [SleepData.durationMs]: apps differ on whether that counts time awake.
 * A session of a [preferredSources] source beats one of another source before any of that.
 */
private fun richerSleepSession(first: SleepData, second: SleepData, preferredSources: Set<String>): SleepData {
    val firstPreferred = first.source in preferredSources
    if (firstPreferred != (second.source in preferredSources)) return if (firstPreferred) first else second
    val firstSpanMs = first.spanMs()
    val secondSpanMs = second.spanMs()
    val longerSpanMs = maxOf(firstSpanMs, secondSpanMs)
    if (longerSpanMs > 0L && minOf(firstSpanMs, secondSpanMs) < longerSpanMs * PARTIAL_NIGHT_SPAN_RATIO) {
        return if (firstSpanMs >= secondSpanMs) first else second
    }
    return compareBy<SleepData> { it.sleepRichnessScore() }
        .thenBy { it.durationMs }
        .thenBy { it.lastModifiedTime ?: Instant.EPOCH }
        .let { comparator -> if (comparator.compare(first, second) >= 0) first else second }
}

private fun SleepData.spanMs(): Long = Duration.between(startTime, endTime).toMillis().coerceAtLeast(0L)

private fun SleepData.sleepRichnessScore(): Int =
    // Stages of sleep make a hypnogram; awake and out-of-bed segments alone (a phone's "away from the bed"
    // marks) are not one and must not outweigh it by their count.
    stages.count { it.stageType.isSleepingStage() }.coerceAtMost(200) * 10 +
        stages.count { !it.stageType.isSleepingStage() }.coerceAtMost(20) +
        listOfNotNull(device, recordingMethod, clientRecordId, clientRecordVersion).size * 5 +
        (if (!title.isNullOrBlank()) 3 else 0) +
        (if (!notes.isNullOrBlank()) 3 else 0)

private fun mergedSleepSessionId(ids: List<String>): String =
    ids.distinct()
        .joinToString(MERGED_SLEEP_SESSION_ID_SEPARATOR) { id ->
            Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(id.toByteArray(Charsets.UTF_8))
        }
        .let { encodedIds -> "$MERGED_SLEEP_SESSION_ID_PREFIX$encodedIds" }

private fun mergedSleepStages(
    orderedSessions: List<SleepData>,
    maxGap: Duration,
): List<SleepStage> {
    // A part without stages in a night that has some was slept as a whole: carry it as a sleeping
    // stage, so the merged session's stages (and the duration read from them) do not drop it.
    val anyStaged = orderedSessions.any { it.stages.isNotEmpty() }
    val stages = orderedSessions
        .flatMap { session ->
            session.stages.ifEmpty {
                if (anyStaged && session.endTime.isAfter(session.startTime)) {
                    listOf(SleepStage(session.startTime, session.endTime, SleepStage.STAGE_SLEEPING))
                } else {
                    emptyList()
                }
            }
        }
        .distinctBy { stage -> Triple(stage.startTime, stage.endTime, stage.stageType) }

    if (stages.isEmpty()) return emptyList()

    val gapStages = orderedSessions
        .zipWithNext()
        .mapNotNull { (previous, next) ->
            val gap = Duration.between(previous.endTime, next.startTime)
            if (!gap.isNegative && gap > Duration.ZERO && gap <= maxGap) {
                SleepStage(
                    startTime = previous.endTime,
                    endTime = next.startTime,
                    stageType = SleepStage.STAGE_AWAKE,
                )
            } else {
                null
            }
        }

    return resolveSleepStages(
        stages = (stages + gapStages).sortedWith(
            compareBy<SleepStage> { it.startTime }.thenBy { it.endTime },
        ),
        sessionStart = orderedSessions.minOf { it.startTime },
        sessionEnd = orderedSessions.maxOf { it.endTime },
    )
}

private fun Int.isSleepingStage(): Boolean = this == SleepStage.STAGE_SLEEPING ||
    this == SleepStage.STAGE_LIGHT || this == SleepStage.STAGE_DEEP || this == SleepStage.STAGE_REM
