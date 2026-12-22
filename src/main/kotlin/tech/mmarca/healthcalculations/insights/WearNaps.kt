package tech.mmarca.healthcalculations.insights

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import tech.mmarca.healthcalculations.model.WearSleepMinute

/** One daytime sleep period. Its identity is its onset minute, which re-estimation keeps. */
data class WearNap(val session: EstimatedSleepSession) {
    val onset: Instant get() = session.onset
    val end: Instant get() = session.end
}

/**
 * Naps and other sleep outside the main night, from the same minutes the
 * night is estimated from. Pure and deterministic.
 *
 * A nap is a run of minutes that are all of: worn, scored as sleep by
 * [SleepWakeModel] (the trees the nights use, without a night window: a nap
 * has none), and with a 5-minute median heart rate clearly below the wearer's
 * waking level. The model replaced the Cole-Kripke [SleepWakeScorer] here as
 * it did for the nights: the scorer reads a continuously moving arm as wake,
 * so a restless nap with a low pulse found no sleep minute at all, while the
 * trees (trained on polysomnography) take the movement together with the pulse
 * and the minutes around it. The pulse drop below the waking level stays the
 * guard against sitting with a moving arm on the sofa. The waking level is
 * the lower quarter ([Config.levelQuantile]) of the heart rate over the worn
 * minutes between 06:00 and 22:00 outside the night sessions. The median
 * was used first: after a busy day it was so high that resting on a sofa
 * (2026-11-04, 52 minutes at 57 to 61 bpm) counted as a nap. Sitting still
 * on a sofa lowers the pulse by a few beats at most, so by day the drop must be at least
 * [Config.dayDropBpm] and [Config.dayDropShare] of the level. These
 * thresholds are judgement, not fitted to data: no nap was recorded
 * against a reference yet.
 *
 * A run counts when it holds at least [Config.minNapMinutes] of sleep and
 * lasts at most [Config.maxNapMinutes]; a longer one is a night the night
 * estimator has not found yet. Short gaps join two runs. A run within
 * [Config.nightGuardMinutes] of a night session is part of that night.
 * The model alone does not tell sleep from sitting still at a desk (it was as sure of sleep for both), so
 * every candidate carries its evidence ([NapReason]: the share of minutes with the pulse under the required
 * drop, the model's wake probability, movement and angle). A candidate is unconfirmed until the wearer
 * answers; [resolve] applies the answers. [Config.minDeepShare] can drop the weak ones, off by default.
 * Between 22:00 and 06:00 a run counts only when a night session exists
 * in the minutes, with the smaller drop of [Config.nightDropBpm], so the
 * first hours of a night nobody estimated yet are not written as a nap.
 *
 * [Config.minNapMinutes] (20) is an app heuristic with no published source: a
 * shorter still, low-pulse stretch is too easily a pause at a desk. The nap
 * studies do not set it. Brooks & Lack (Sleep 29(6):831-840, 2006,
 * doi:10.1093/sleep/29.6.831) compared 24 young good sleepers' naps of exactly 5,
 * 10, 20 and 30 minutes of *sleep* after a night cut to about 5 hours and found the 10-minute nap
 * most recuperative overall; it says nothing about the shortest nap worth
 * detecting from a wrist. Every number in [Config] is this app's own choice.
 */
object WearNaps {

    data class Config(
        val minNapMinutes: Int = 20,
        val maxNapMinutes: Int = 240,
        /** Worn waking minutes needed to know the wearer's waking level. */
        val minBaselineMinutes: Int = 90,
        /**
         * Where in the day's sorted pulses the waking level sits: 0.5 is the median, 0.25 the lower
         * quarter. The median of a busy day is high, and a resting pulse on the sofa then looks like
         * sleep. The lower quarter is the wearer's own rest.
         */
        val levelQuantile: Float = 0.25f,
        val dayDropBpm: Float = 10f,
        val dayDropShare: Float = 0.12f,
        val nightDropBpm: Float = 6f,
        val nightDropShare: Float = 0.08f,
        val dayStartHour: Int = 6,
        val dayEndHour: Int = 22,
        val heartRateMedianHalf: Int = 2,
        val gapMergeMinutes: Int = 5,
        val nightGuardMinutes: Int = 30,
        /** How far the onset may move back over still minutes with the pulse under the waking level. */
        val onsetLookbackMinutes: Int = 15,
        val onsetLookbackDropBpm: Float = 3f,
        /**
         * The share of a nap's minutes whose pulse is at least the required drop under the waking level. Sleep
         * holds the pulse down; sitting still at a desk dips under the line now and then and comes back, so
         * only about half of its minutes are under it. Off by default (0): the share is handed back on every
         * candidate as [NapReason.deepShare], evidence the app weighs with the wearer's answer, and a bus nap
         * must not be lost to a threshold. On the three episodes seen the share was 1.0 for a real nap and
         * 0.44 and 0.52 for two evenings at a desk; 0.7 would separate those, three episodes are not a validation.
         */
        val minDeepShare: Float = 0f,
        val wear: WearStateDetector.Config = WearStateDetector.Config(),
    )

    /** The naps in [minutes], oldest first, outside the nights the same minutes hold. */
    fun detectAll(minutes: List<WearSleepMinute>, offset: ZoneOffset, config: Config = Config()): List<WearNap> =
        detectAllWithReasons(minutes, offset, config).naps.map { it.nap }

    /** Like [detectAll], with the numbers behind each nap. */
    fun detectAllWithReasons(minutes: List<WearSleepMinute>, offset: ZoneOffset, config: Config = Config()): Report {
        if (minutes.isEmpty()) return Report(null, 0, emptyList())
        val first = minutes.minOf { it.time }.atOffset(offset).toLocalDate()
        val last = minutes.maxOf { it.time }.atOffset(offset).toLocalDate()
        val nights = generateSequence(first) { it.plusDays(1) }.takeWhile { !it.isAfter(last.plusDays(1)) }
            .mapNotNull { WearNight.estimate(minutes, it, offset)?.session }
            .toList()
        return detectWithReasons(minutes, nights, config)
    }

    /** The naps on the calendar day [date] of [offset], from minutes that cover the day. */
    fun ofDay(minutes: List<WearSleepMinute>, date: LocalDate, offset: ZoneOffset, config: Config = Config()): List<WearNap> =
        ofDayWithReasons(minutes, date, offset, config).naps.map { it.nap }

    /** Like [ofDay], with the numbers behind each nap. The waking level is the one the whole minute list gave. */
    fun ofDayWithReasons(minutes: List<WearSleepMinute>, date: LocalDate, offset: ZoneOffset, config: Config = Config()): Report {
        val from = date.atStartOfDay().toInstant(offset)
        val to = date.plusDays(1).atStartOfDay().toInstant(offset)
        val all = detectAllWithReasons(minutes, offset, config)
        return all.copy(naps = all.naps.filter { !it.nap.onset.isBefore(from) && it.nap.onset.isBefore(to) })
    }

    fun detect(minutes: List<WearSleepMinute>, nights: List<EstimatedSleepSession>, config: Config = Config()): List<WearNap> =
        detectWithReasons(minutes, nights, config).naps.map { it.nap }

    /** Why a nap was found: the numbers [detect] compared. */
    data class NapReason(
        val nap: WearNap,
        /** The waking level the pulse was compared with, in beats per minute. */
        val wakingLevel: Float,
        /** The drop under the waking level that the run needed. */
        val requiredDrop: Float,
        /** True when the run started in the waking hours, so the larger day drop applied. */
        val daytime: Boolean,
        /** Median of the smoothed pulse over the nap, or null when it holds no pulse. */
        val medianHeartRate: Float?,
        /** The share of the nap's minutes labelled sleep, 0 to 1. */
        val sleepShare: Float,
        /** Mean movement count over the nap's minutes. */
        val meanMovement: Float,
        /** Minutes the onset moved back over still minutes with a low pulse. */
        val onsetLookbackMinutes: Int,
        /** The share of the nap's minutes whose pulse was at least [requiredDrop] under the waking level, 0 to 1. */
        val deepShare: Float,
        /** Quartiles of the model's smoothed wake probability over the nap, [low, median, high]. */
        val wakeProbability: List<Float>,
        /** The share of the nap's minutes with a wake probability under 0.5, 0 to 1. */
        val sleepVoteShare: Float,
        /** Mean drop of the smoothed pulse under the waking level, in beats per minute. */
        val meanPulseDrop: Float,
        /** Mean change of the arm's z-angle per minute, degrees, or null when no minute had one. */
        val meanAngleChange: Float?,
        /**
         * The intervals the wearer answered "yes" to, which this candidate overlaps. Confirmation is bound to them:
         * a candidate is [confirmed] only where they cover it, so a span a re-estimate widened or bridged beyond what
         * was answered stays unconfirmed and is asked on its own.
         */
        val yesIntervals: List<NapAnswer> = emptyList(),
    ) {
        /**
         * Whether the answered intervals cover the candidate's span, give or take [ConfirmTolerance]: a
         * re-estimate moves an onset or end by a few minutes, a bridged or widened span does not count as answered.
         */
        val confirmed: Boolean
            get() {
                val from = nap.onset
                val to = nap.end
                var coveredUpTo = from
                var uncovered = 0L
                for (y in yesIntervals.sortedBy { it.from }) {
                    if (!y.to.isAfter(coveredUpTo)) continue
                    if (y.from.isAfter(coveredUpTo)) uncovered += minOf(y.from, to).epochSecond - coveredUpTo.epochSecond
                    coveredUpTo = maxOf(coveredUpTo, minOf(y.to, to))
                }
                if (coveredUpTo.isBefore(to)) uncovered += to.epochSecond - coveredUpTo.epochSecond
                return yesIntervals.isNotEmpty() && uncovered <= ConfirmTolerance.seconds
            }
    }

    /** The waking level and the naps with their reasons. [wakingLevel] is null when too few minutes made one. */
    data class Report(
        val wakingLevel: Float?,
        /** Worn waking-hour minutes with a pulse outside the nights: the baseline's input. */
        val baselineMinutes: Int,
        val naps: List<NapReason>,
    )

    /** How much of a candidate's span may lie outside the answered intervals and still count as answered. */
    val ConfirmTolerance: java.time.Duration = java.time.Duration.ofMinutes(5)

    /** The wearer's answer to "did you sleep from [from] to [to]". */
    data class NapAnswer(val from: Instant, val to: Instant, val slept: Boolean)

    private fun overlaps(a: Instant, b: Instant, c: Instant, d: Instant) = a.isBefore(d) && c.isBefore(b)

    /**
     * The candidates after the wearer's [answers]. A candidate that overlaps a "no" is dropped (a "no" always wins,
     * also over an earlier "yes"). The "yes" answers it overlaps are added to its [NapReason.yesIntervals]; it is
     * [NapReason.confirmed] only where they cover it, so re-applying an answer to a span that has since been widened
     * does not confirm the widened part. One nobody answered stays unconfirmed (the app writes only confirmed ones).
     * Overlap, not the onset, is what matches: a re-estimate moves a nap's onset by a few minutes.
     */
    fun resolve(candidates: List<NapReason>, answers: List<NapAnswer>): List<NapReason> = candidates.mapNotNull { candidate ->
        val hits = answers.filter { overlaps(it.from, it.to, candidate.nap.onset, candidate.nap.end) }
        when {
            hits.any { !it.slept } -> null
            hits.isNotEmpty() -> candidate.copy(yesIntervals = (candidate.yesIntervals + hits).distinct())
            else -> candidate
        }
    }

    /**
     * The candidates the app keeps after a re-estimate: a [fresh] one replaces the [known] ones it overlaps (the onset
     * may have moved, or the evidence changed) and inherits their answered intervals but not their confirmation: it
     * is [NapReason.confirmed] only where those intervals cover it, so a confirmed candidate bridged with an
     * unanswered one stays unconfirmed. A known one that [fresh] no longer holds stays (the estimate needs the day
     * around a nap, so a shorter or later input can lose it; the app expires it). A fresh one nothing overlaps is new.
     * Sorted by onset. The app should call [update], which also applies the answers to the whole list.
     */
    fun merge(known: List<NapReason>, fresh: List<NapReason>): List<NapReason> {
        val kept = known.filter { old -> fresh.none { overlaps(old.nap.onset, old.nap.end, it.nap.onset, it.nap.end) } }
        val replaced = fresh.map { new ->
            val inherited = known.filter { overlaps(it.nap.onset, it.nap.end, new.nap.onset, new.nap.end) }.flatMap { it.yesIntervals }
            new.copy(yesIntervals = (new.yesIntervals + inherited).distinct())
        }
        return (kept + replaced).sortedBy { it.nap.onset }
    }

    /**
     * The one entry point for the app after each estimate: [merge] [known] with [fresh], then [resolve] over the
     * complete list with every [answers] the wearer has given. A "no" therefore removes an overlapping known
     * candidate too, and a "yes" stays bound to the interval answered.
     */
    fun update(known: List<NapReason>, fresh: List<NapReason>, answers: List<NapAnswer>): List<NapReason> =
        resolve(merge(known, fresh), answers)

    private fun List<Float>.quantile(q: Float): Float = this[((size - 1) * q).toInt()]

    /** The one calculation behind [detect]: the same naps, each with the numbers that decided it. */
    fun detectWithReasons(minutes: List<WearSleepMinute>, nights: List<EstimatedSleepSession>, config: Config = Config()): Report {
        val grid = WearMinuteGrid.of(minutes) ?: return Report(null, 0, emptyList())
        val wear = WearStateDetector.detect(grid, config.wear)
        val inNight = BooleanArray(grid.size)
        val guarded = BooleanArray(grid.size)
        for (night in nights) {
            val onset = grid.indexOf(night.onset) ?: if (night.onset.isBefore(grid.timeAt(0))) 0 else continue
            val end = grid.indexOf(night.end) ?: grid.size
            for (index in onset until end) inNight[index] = true
            for (index in maxOf(0, onset - config.nightGuardMinutes) until minOf(grid.size, end + config.nightGuardMinutes)) {
                guarded[index] = true
            }
        }
        val (baselineOrNull, baselineMinutes) = wakingLevel(grid, wear, inNight, config)
        val baseline = baselineOrNull ?: return Report(null, baselineMinutes, emptyList())
        val wake = SleepWakeModel.smoothedWake(grid, null)
        val labels = SleepWakeModel.labels(grid, wear, wake)
        val rate = FloatArray(grid.size) { if (wear.isWorn(it)) grid.heartRate[it] else Float.NaN }
        val smooth = SptWindowDetector.rollingMedian(rate, config.heartRateMedianHalf)
        val hasNight = nights.isNotEmpty()
        val quiet = BooleanArray(grid.size) { index ->
            val daytime = isDaytime(grid, index, config)
            (daytime || hasNight) && !guarded[index] && wear.isWorn(index) && labels[index] == SleepLabels.Sleep &&
                !smooth[index].isNaN() && smooth[index] <= baseline - drop(baseline, daytime, config)
        }
        val naps = runs(quiet, wear, config).mapNotNull { run ->
            val widened = earlier(grid, wear, smooth, baseline, labels, run, config)
            val nap = napOf(grid, labels, widened, config) ?: return@mapNotNull null
            val daytime = isDaytime(grid, run.first, config)
            // Over the widened span, lead-in included: measured on the three episodes seen, the run alone gave 0.52,
            // 0.85 and 0.96 (a run is quiet by definition, so the share says little), the widened span 0.44, 0.52
            // and 1.0, which is the part of the evidence that told a desk from a bus.
            val deepShare = widened.count { !smooth[it].isNaN() && smooth[it] <= baseline - drop(baseline, isDaytime(grid, it, config), config) }
                .toFloat() / (widened.last - widened.first + 1)
            if (deepShare < config.minDeepShare) return@mapNotNull null
            val pulses = widened.map { smooth[it] }.filter { !it.isNaN() }.sorted()
            NapReason(
                nap = nap,
                wakingLevel = baseline,
                requiredDrop = drop(baseline, daytime, config),
                daytime = daytime,
                medianHeartRate = pulses.getOrNull(pulses.size / 2),
                sleepShare = widened.count { labels[it] == SleepLabels.Sleep }.toFloat() / (widened.last - widened.first + 1),
                meanMovement = widened.map { grid.movement[it] }.average().toFloat(),
                onsetLookbackMinutes = run.first - widened.first,
                deepShare = deepShare,
                wakeProbability = widened.map { wake[it] }.sorted().let { listOf(it.quantile(0.25f), it.quantile(0.5f), it.quantile(0.75f)) },
                sleepVoteShare = widened.count { wake[it] < SleepWakeModel.WakeProbability }.toFloat() / (widened.last - widened.first + 1),
                meanPulseDrop = pulses.takeIf { it.isNotEmpty() }?.let { baseline - it.average().toFloat() } ?: 0f,
                meanAngleChange = widened.map { grid.zAngleDelta[it] }.filter { !it.isNaN() }.takeIf { it.isNotEmpty() }?.average()?.toFloat(),
            )
        }
        return Report(baseline, baselineMinutes, naps)
    }

    /**
     * The model's smoothing calls the first minutes after wakefulness wake,
     * and the pulse needs minutes to fall: both put the onset late. Walk it
     * back over still, worn minutes whose pulse is already under the waking
     * level, and score them as sleep.
     */
    private fun earlier(
        grid: WearMinuteGrid,
        wear: WearStates,
        smooth: FloatArray,
        baseline: Float,
        labels: CharArray,
        run: IntRange,
        config: Config,
    ): IntRange {
        var start = run.first
        while (start > 0 && run.first - start < config.onsetLookbackMinutes) {
            val at = start - 1
            val still = wear.isWorn(at) && grid.movement[at] <= 0f && !smooth[at].isNaN() && smooth[at] <= baseline - config.onsetLookbackDropBpm
            if (!still) break
            start = at
        }
        for (index in start until run.first) labels[index] = SleepLabels.Sleep
        return start..run.last
    }

    private fun isDaytime(grid: WearMinuteGrid, index: Int, config: Config): Boolean {
        val hour = grid.timeAt(index).atOffset(grid.zoneOffsetAt(index)).hour
        return hour in config.dayStartHour until config.dayEndHour
    }

    private fun drop(baseline: Float, daytime: Boolean, config: Config): Float =
        if (daytime) maxOf(config.dayDropBpm, config.dayDropShare * baseline) else maxOf(config.nightDropBpm, config.nightDropShare * baseline)

    /**
     * The [Config.levelQuantile] of the heart rate of worn waking-hour minutes outside the nights (null
     * with too few), and how many minutes it held.
     */
    private fun wakingLevel(grid: WearMinuteGrid, wear: WearStates, inNight: BooleanArray, config: Config): Pair<Float?, Int> {
        val values = ArrayList<Float>()
        for (index in 0 until grid.size) {
            if (inNight[index] || !wear.isWorn(index) || !isDaytime(grid, index, config) || !grid.hasPulse(index)) continue
            values += grid.heartRate[index]
        }
        if (values.size < config.minBaselineMinutes) return null to values.size
        values.sort()
        return values[(values.size * config.levelQuantile).toInt().coerceIn(0, values.size - 1)] to values.size
    }

    /** Runs of quiet minutes, a gap of at most the merge length joining two when it stays worn. */
    private fun runs(quiet: BooleanArray, wear: WearStates, config: Config): List<IntRange> {
        val merged = ArrayList<IntRange>()
        var start = -1
        for (index in 0..quiet.size) {
            val on = index < quiet.size && quiet[index]
            if (on && start < 0) start = index
            if (!on && start >= 0) {
                val previous = merged.lastOrNull()
                if (previous != null && start - previous.last - 1 <= config.gapMergeMinutes &&
                    (previous.last + 1 until start).all { wear.isWorn(it) }
                ) {
                    merged[merged.size - 1] = previous.first until index
                } else {
                    merged += start until index
                }
                start = -1
            }
        }
        return merged
    }

    private fun napOf(grid: WearMinuteGrid, labels: CharArray, run: IntRange, config: Config): WearNap? {
        val length = run.last - run.first + 1
        val asleep = run.count { labels[it] == SleepLabels.Sleep }
        if (length > config.maxNapMinutes || asleep < config.minNapMinutes) return null
        val spans = ArrayList<EstimatedStageSpan>()
        var from = run.first
        for (index in run.first + 1..run.last + 1) {
            if (index > run.last || stageOf(labels[index]) != stageOf(labels[from])) {
                spans += EstimatedStageSpan(grid.timeAt(from), grid.timeAt(index), stageOf(labels[from]))
                from = index
            }
        }
        val awake = run.count { labels[it] == SleepLabels.Wake }
        val session = EstimatedSleepSession(
            onset = grid.timeAt(run.first),
            end = grid.timeAt(run.last + 1),
            inProgress = grid.size - (run.last + 1) < IN_PROGRESS_MINUTES,
            stages = spans,
            sleepMinutes = asleep,
            awakeMinutes = awake,
            unknownMinutes = length - asleep - awake,
            deepThreshold = 0.6f,
            remThreshold = 0.6f,
        )
        return WearNap(session)
    }

    /** A nap is too short for deep and REM: sleep is light, the rest awake or unknown. */
    private fun stageOf(label: Char): EstimatedStage = when (label) {
        SleepLabels.Sleep -> EstimatedStage.LIGHT
        SleepLabels.Wake -> EstimatedStage.AWAKE
        else -> EstimatedStage.UNKNOWN
    }

    private const val IN_PROGRESS_MINUTES = 20
}
