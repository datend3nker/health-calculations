package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.Instant

/**
 * What the phone in the wearer's hand says of an estimated night: whoever is using it is awake.
 *
 * Heart rate and movement miss most of the time someone lies awake and still, and reading a phone in
 * bed is lying still. So, on a night another estimator found:
 * - The minutes a phone was in use are awake.
 * - A use soon after the night began means that it had not: the night begins after it, and again so if
 *   the next use comes as soon. The same backwards from its end: someone who picks up the phone and
 *   stays in bed a little longer woke when they picked it up.
 *
 * A use is from an unlock to the screen going dark. One that lasts very long says less with every
 * minute, for a film goes on when its viewer sleeps, so only its beginning counts.
 * A phone in use through much of the night is not the sleeper's, and says nothing.
 *
 * Only what was seen counts: a night without a use stays as it was. The durations are app heuristics,
 * with no sleep lab behind them. Pure and deterministic.
 */
object PhoneUse {

    /** The phone unlocked at [from] and dark again at [to]. */
    data class Use(val from: Instant, val to: Instant)

    data class Config(
        /** A use within this of the night's beginning, or of its end, moves it. */
        val edge: Duration = Duration.ofMinutes(30),
        /** How much of a use counts, from its unlock on. */
        val longestUse: Duration = Duration.ofMinutes(30),
        /** With less than this share of its sleep left, the night stays as it was: the phone was someone else's. */
        val minSleepLeft: Float = 0.5f,
    )

    /** [session] with [uses] taken into account. The session itself where they change nothing. */
    fun applied(session: EstimatedSleepSession, uses: List<Use>, config: Config = Config()): EstimatedSleepSession {
        val counted = uses.filter { it.to > it.from }
            .map { Use(minuteOf(it.from), minuteAfter(minOf(it.to, it.from + config.longestUse))) }
            .filter { it.to > session.onset && it.from < session.end }
            .sortedBy { it.from }
        if (counted.isEmpty()) return session

        var onset = session.onset
        for (use in counted) if (use.from < onset + config.edge) onset = maxOf(onset, use.to)
        var end = session.end
        for (use in counted.sortedByDescending { it.to }) if (use.to > end - config.edge) end = minOf(end, use.from)
        if (onset >= end) return session

        // Where a use moved an edge the night begins, or ends, asleep; an edge none moved is the estimator's.
        val spans = awake(session.stages, counted).mapNotNull { it.within(onset, end) }
            .let { inside -> if (onset == session.onset) inside else inside.dropWhile { it.stage !in ASLEEP } }
            .let { inside -> if (end == session.end) inside else inside.dropLastWhile { it.stage !in ASLEEP } }
        val slept = spans.minutes { it in ASLEEP }
        if (spans.isEmpty() || slept < config.minSleepLeft * session.sleepMinutes) return session
        return session.copy(
            onset = spans.first().start,
            end = spans.last().end,
            stages = spans,
            sleepMinutes = slept,
            awakeMinutes = spans.minutes { it == EstimatedStage.AWAKE },
            unknownMinutes = spans.minutes { it == EstimatedStage.UNKNOWN },
        )
    }

    /** [stages] with the minutes of [uses] awake, but for those without a watch on the wrist. Neighbours of a stage are one. */
    private fun awake(stages: List<EstimatedStageSpan>, uses: List<Use>): List<EstimatedStageSpan> {
        val out = mutableListOf<EstimatedStageSpan>()
        fun add(span: EstimatedStageSpan) {
            val last = out.lastOrNull()
            if (last != null && last.stage == span.stage && last.end == span.start) out[out.lastIndex] = last.copy(end = span.end)
            else if (span.end > span.start) out += span
        }
        for (span in stages.sortedBy { it.start }) {
            var at = span.start
            if (span.stage != EstimatedStage.UNKNOWN) {
                for (use in uses) {
                    val from = maxOf(use.from, at)
                    val to = minOf(use.to, span.end)
                    if (from >= to) continue
                    add(EstimatedStageSpan(at, from, span.stage))
                    add(EstimatedStageSpan(from, to, EstimatedStage.AWAKE))
                    at = to
                }
            }
            add(EstimatedStageSpan(at, span.end, span.stage))
        }
        return out
    }

    private fun EstimatedStageSpan.within(from: Instant, to: Instant): EstimatedStageSpan? =
        copy(start = maxOf(start, from), end = minOf(end, to)).takeIf { it.end > it.start }

    private fun List<EstimatedStageSpan>.minutes(counts: (EstimatedStage) -> Boolean): Int =
        filter { counts(it.stage) }.sumOf { Duration.between(it.start, it.end).seconds }.let { (it / SECONDS_PER_MINUTE).toInt() }

    private fun minuteOf(time: Instant): Instant =
        Instant.ofEpochSecond(Math.floorDiv(time.epochSecond, SECONDS_PER_MINUTE) * SECONDS_PER_MINUTE)

    private fun minuteAfter(time: Instant): Instant =
        minuteOf(time).let { if (it == time) it else it.plusSeconds(SECONDS_PER_MINUTE) }

    private const val SECONDS_PER_MINUTE = 60L
    private val ASLEEP = setOf(EstimatedStage.LIGHT, EstimatedStage.DEEP, EstimatedStage.REM)
}
