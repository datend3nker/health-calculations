package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.ln
import kotlin.math.sqrt
import tech.mmarca.healthcalculations.model.HrvSample
import tech.mmarca.healthcalculations.model.SleepData
import tech.mmarca.healthcalculations.model.mergeSleepSessions
import tech.mmarca.healthcalculations.model.sleepDurationMsFromStages
import tech.mmarca.healthcalculations.stats.medianOrNull
import tech.mmarca.healthcalculations.stats.timeBucketedAverageOrNull

/**
 * The fewest nights a baseline rests on: the ten daily values Kiviniemi et al.
 * took their reference from (Eur J Appl Physiol 2007;101(6):743-751,
 * doi:10.1007/s00421-007-0552-2).
 */
private const val MinimumBaselineNights = 10

/**
 * The least spread a baseline is read with, as a share of its mean: the 2.1 %
 * by which a whole night's ln rMSSD differed between two nights after the same
 * easy day (coefficient of variation, Nuuttila et al. 2022, see
 * [nightRmssdByDate]). Under it a difference is the measure's own noise, so a
 * very even sleeper's small dip does not read as a drop.
 */
private const val NightToNightNoiseShare = 0.021

/** Sleep shorter than this is a nap, not a night. App heuristic, no published source. */
private val MinimumNightSleep: Duration = Duration.ofHours(3)

/**
 * Several readings must span this share of the night to stand for it: a watch
 * that stopped after the first hour did not measure the night. One reading
 * alone counts, since some sources write one value for the whole night. App
 * heuristic, no published source.
 */
private const val MinimumNightReadingSpanShare = 0.5

/**
 * A personal HRV baseline: the mean and the night-to-night standard deviation
 * of the natural log of each night's rMSSD. The log tames rMSSD's skew (Plews,
 * Laursen, Stanley, Kilding and Buchheit, Sports Med 2013;43(9):773-781,
 * doi:10.1007/s40279-013-0071-8), and the spread is each person's own instead
 * of a fixed share of the mean. Build it from the four weeks of nights before
 * the day, the baseline period of Vesterinen et al. (Med Sci Sports Exerc
 * 2016;48(7):1347-1354, doi:10.1249/MSS.0000000000000910), each night valued
 * by [nightRmssdByDate], so the baseline and the night held against it are the
 * same measure.
 */
data class HrvBaseline(
    val lnRmssdMean: Double,
    val lnRmssdSd: Double,
) {
    /**
     * How far [rmssdMs] lies from the mean, in standard deviations of the log, the
     * deviation at least the night-to-night noise ([NightToNightNoiseShare] of the
     * mean). Null for a value that is not positive or a baseline without a spread.
     */
    fun standardDeviationsFromMean(rmssdMs: Double): Double? {
        if (rmssdMs <= 0.0 || !(lnRmssdSd > 0.0)) return null
        val spread = maxOf(lnRmssdSd, NightToNightNoiseShare * lnRmssdMean)
        return (ln(rmssdMs) - lnRmssdMean) / spread
    }

    companion object {
        /**
         * The baseline of [nightlyRmssdMs], one value a night; null with fewer than
         * [MinimumBaselineNights] positive values or no spread.
         */
        fun of(nightlyRmssdMs: Collection<Double>): HrvBaseline? {
            val logs = nightlyRmssdMs.filter { it > 0.0 }.map { ln(it) }
            if (logs.size < MinimumBaselineNights) return null
            val mean = logs.average()
            val sd = sqrt(logs.sumOf { (it - mean) * (it - mean) } / (logs.size - 1))
            // Identical nights leave rounding noise, not a spread.
            if (sd < 1e-9) return null
            return HrvBaseline(lnRmssdMean = mean, lnRmssdSd = sd)
        }
    }
}

/** A night, its sessions merged into one, and its rMSSD. */
internal data class NightRmssd(val night: SleepData, val rmssdMs: Double)

/**
 * Each night's rMSSD, by the date the night ends on: the time-weighted mean of
 * the positive readings inside the night. A whole night's mean is as reliable
 * night to night as the morning value and shows a hard day's load more clearly
 * (Nuuttila, Seipäjärvi, Kyröläinen and Nummela, Int J Sports Physiol Perform
 * 2022;17(8):1296-1303, doi:10.1123/ijspp.2022-0145).
 *
 * The night is the longest sleep ending on the date, its pieces joined across a
 * short waking ([mergeSleepSessions]). Sleep under three hours is a nap and no
 * night, and several readings count only when they span half the night (app
 * heuristics). A date without such a night is left out. [hrvSamples] must cover
 * the sessions, the hours before midnight included.
 */
fun nightRmssdByDate(
    sessions: List<SleepData>,
    hrvSamples: List<HrvSample>,
    zone: ZoneId = ZoneId.systemDefault(),
): Map<LocalDate, Double> = nightsRmssd(sessions, hrvSamples, zone).mapValues { it.value.rmssdMs }

internal fun nightsRmssd(
    sessions: List<SleepData>,
    hrvSamples: List<HrvSample>,
    zone: ZoneId,
): Map<LocalDate, NightRmssd> {
    val positive = hrvSamples.filter { it.rmssdMs > 0.0 }
    if (positive.isEmpty()) return emptyMap()
    return mergeSleepSessions(sessions).groupBy { it.endTime.atZone(zone).toLocalDate() }
        .mapNotNull { (date, nightSessions) ->
            val night = nightSessions.mainSleepSession() ?: return@mapNotNull null
            if (sleepDurationMsFromStages(night.stages, night.durationMs) < MinimumNightSleep.toMillis()) {
                return@mapNotNull null
            }
            val readings = positive.filter { !it.time.isBefore(night.startTime) && !it.time.isAfter(night.endTime) }
            if (readings.size > 1) {
                val span = Duration.between(readings.minOf { it.time }, readings.maxOf { it.time }).toMillis()
                val nightMillis = Duration.between(night.startTime, night.endTime).toMillis()
                if (span < MinimumNightReadingSpanShare * nightMillis) return@mapNotNull null
            }
            val rmssd = readings.timeBucketedAverageOrNull(time = { it.time }, value = { it.rmssdMs })
                ?: return@mapNotNull null
            date to NightRmssd(night, rmssd)
        }
        .toMap()
}

/** Days of daytime values a daytime baseline looks back over. App heuristic, no published source. */
const val DaytimeBaselineWindowDays = 28

/**
 * The fewest days with a daytime value a daytime baseline is given for. App
 * heuristic, no published source; the night baseline's own minimum is
 * [MinimumBaselineNights].
 */
const val MinimumDaytimeBaselineDays = 7

/**
 * The fewest daytime windows a day's value is taken from; a day with fewer is
 * left out of the baseline. App heuristic, no published source.
 */
const val MinimumDaytimeWindowsPerDay = 3

/**
 * Each day's daytime rMSSD (not used for stress: see [daytimeMeanNnByDate]), the median of the day's positive readings that lie
 * outside every sleep session, by the local date of the reading. A reading is
 * night when it lies inside a session of [sessions] (its ends included), else
 * day. Days with fewer than [MinimumDaytimeWindowsPerDay] readings are left
 * out. Kept apart from [nightRmssdByDate]: the two are different measures and
 * must not be held against each other's baseline. [hrvSamples] are expected to
 * be short windows taken while the wearer was still; this function does not
 * check that.
 */
fun daytimeRmssdByDate(
    sessions: List<SleepData>,
    hrvSamples: List<HrvSample>,
    zone: ZoneId = ZoneId.systemDefault(),
): Map<LocalDate, Double> =
    hrvSamples
        .filter { sample -> sample.rmssdMs > 0.0 && sessions.none { !sample.time.isBefore(it.startTime) && !sample.time.isAfter(it.endTime) } }
        .groupBy { it.time.atZone(zone).toLocalDate() }
        .filterValues { it.size >= MinimumDaytimeWindowsPerDay }
        .mapValues { (_, day) -> day.map { it.rmssdMs }.medianOrNull()!! }

/**
 * Each day's daytime mean NN interval (ms), the median of the day's windows that lie outside every
 * sleep session, carry a positive [HrvSample.meanNnMs] and were not [HrvSample.moving], by the
 * local date of the reading. Days with fewer than [MinimumDaytimeWindowsPerDay] such windows are
 * left out. This is what daytime stress reads: MeanNN is a valid ultra-short feature for stress,
 * rMSSD is not (Castaldo et al. 2019, doi:10.1186/s12911-019-0742-y). A window without a
 * [HrvSample.moving] flag counts as at rest.
 */
fun daytimeMeanNnByDate(
    sessions: List<SleepData>,
    hrvSamples: List<HrvSample>,
    zone: ZoneId = ZoneId.systemDefault(),
): Map<LocalDate, Double> =
    atRestDaytimeWindows(sessions, hrvSamples)
        .groupBy { it.time.atZone(zone).toLocalDate() }
        .filterValues { it.size >= MinimumDaytimeWindowsPerDay }
        .mapValues { (_, day) -> day.mapNotNull { it.meanNnMs }.medianOrNull()!! }

/** The windows [daytimeMeanNnByDate] reads: daytime, with a mean NN, and not moving. */
internal fun atRestDaytimeWindows(sessions: List<SleepData>, hrvSamples: List<HrvSample>): List<HrvSample> =
    hrvSamples.filter { sample ->
        (sample.meanNnMs ?: 0.0) > 0.0 && !sample.moving &&
            sessions.none { !sample.time.isBefore(it.startTime) && !sample.time.isAfter(it.endTime) }
    }

/** The daytime mean-NN baseline for [day], as [daytimeRmssdBaseline] is for rMSSD: the median of the 28 days before. */
fun daytimeMeanNnBaseline(dailyDaytimeMeanNnMs: Map<LocalDate, Double>, day: LocalDate): Double? =
    daytimeRmssdBaseline(dailyDaytimeMeanNnMs, day)

/**
 * The daytime baseline for [day]: the median of [dailyDaytimeRmssdMs] over the
 * [DaytimeBaselineWindowDays] days before it ([day] itself left out). Null with
 * fewer than [MinimumDaytimeBaselineDays] days with a value.
 */
fun daytimeRmssdBaseline(
    dailyDaytimeRmssdMs: Map<LocalDate, Double>,
    day: LocalDate,
): Double? {
    val from = day.minusDays(DaytimeBaselineWindowDays.toLong())
    val values = dailyDaytimeRmssdMs.filter { (date, value) -> date >= from && date < day && value > 0.0 }.values
    if (values.size < MinimumDaytimeBaselineDays) return null
    return values.medianOrNull()
}
