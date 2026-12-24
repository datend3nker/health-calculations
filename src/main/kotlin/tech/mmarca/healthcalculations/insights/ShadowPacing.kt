package tech.mmarca.healthcalculations.insights

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import tech.mmarca.healthcalculations.geo.haversineMeters

/**
 * Shadow training: a workout run against an earlier one on the same route. [ShadowReference] is the compact copy of the
 * earlier workout, [ShadowRouteMatcher] finds how far along its route the wearer is, and [shadowStatus] says how far
 * ahead or behind that is. The watch computes with these; the phone builds the reference ([buildShadowReference]).
 */

/**
 * At [pointDistanceMeters] `i` the earlier workout had run [pointElapsedSeconds] `i` seconds, pauses not counted.
 * Heart rate and power are optional columns of the same length (empty without). The route is a polyline in
 * microdegrees, or empty. The shadow is faster by the target: every reference time is multiplied by
 * `1 - targetImprovementPercent / 100` and reduced by [targetImprovementSeconds] spread evenly over the distance.
 */
data class ShadowReference(
    val distanceMeters: Int,
    val durationSeconds: Int,
    val pointDistanceMeters: List<Int>,
    val pointElapsedSeconds: List<Int>,
    val pointHeartRateBpm: List<Int> = emptyList(),
    val pointPowerWatts: List<Int> = emptyList(),
    val routeLatMicro: List<Int> = emptyList(),
    val routeLonMicro: List<Int> = emptyList(),
    val targetImprovementPercent: Int = 0,
    val targetImprovementSeconds: Int = 0,
    /** A short label for the screen, such as the earlier workout's date. */
    val label: String = "",
) {
    /** Whether there is a table to run against: two points or more, distances rising, times never falling. */
    val isUsable: Boolean
        get() = distanceMeters > 0 && pointDistanceMeters.size >= 2 && pointElapsedSeconds.size == pointDistanceMeters.size &&
            pointDistanceMeters.last() <= distanceMeters &&
            pointDistanceMeters.zipWithNext().all { (a, b) -> a < b } && pointElapsedSeconds.zipWithNext().all { (a, b) -> a <= b }

    /** The shadow's time over the whole distance, seconds: the earlier workout's, made faster by the target. */
    val targetSeconds: Int get() = secondsAt(distanceMeters.toDouble()).roundToInt()

    /** The table the shadow runs by, from the start to the whole distance, with the target taken off. */
    private val shadow: Pair<List<Int>, List<Double>> by lazy {
        val distances = pointDistanceMeters.toMutableList()
        val elapsed = pointElapsedSeconds.toMutableList()
        if (distances.first() > 0) {
            distances.add(0, 0)
            elapsed.add(0, 0)
        }
        if (distances.last() < distanceMeters) {
            distances.add(distanceMeters)
            elapsed.add(elapsed.last())
        }
        val times = MutableList(distances.size) { i ->
            val faster = elapsed[i] * (1 - targetImprovementPercent / 100.0) -
                targetImprovementSeconds.toDouble() * distances[i] / distanceMeters
            max(0.0, faster)
        }
        // Seconds taken evenly off the distance can turn a fast stretch backwards: the shadow waits there instead,
        // and still arrives at the target time.
        for (i in times.lastIndex - 1 downTo 0) times[i] = min(times[i], times[i + 1])
        distances to times
    }

    /** When the shadow is at [meters], seconds from its start. */
    fun secondsAt(meters: Double): Double {
        val (distances, times) = shadow
        return interpolate(meters.coerceIn(0.0, distanceMeters.toDouble()), distances, times)
    }

    /** How far the shadow is after [seconds]: the inverse of [secondsAt], at most the whole distance. */
    fun metersAt(seconds: Double): Double {
        var low = 0.0
        var high = distanceMeters.toDouble()
        if (seconds >= secondsAt(high)) return high
        repeat(BISECTIONS) {
            val middle = (low + high) / 2
            if (secondsAt(middle) < seconds) low = middle else high = middle
        }
        return low
    }

    /** The shadow's pace around [meters], seconds a kilometre; null where it cannot be told. */
    fun paceAt(meters: Double): Double? {
        val from = (meters - PACE_HALF_WINDOW_METERS).coerceAtLeast(0.0)
        val to = (meters + PACE_HALF_WINDOW_METERS).coerceAtMost(distanceMeters.toDouble())
        if (to - from < 1) return null
        return ((secondsAt(to) - secondsAt(from)) / (to - from) * 1000).takeIf { it > 0 }
    }

    fun heartRateAt(meters: Double): Int? = column(meters, pointHeartRateBpm)

    fun powerAt(meters: Double): Int? = column(meters, pointPowerWatts)

    private fun column(meters: Double, values: List<Int>): Int? =
        if (values.size == pointDistanceMeters.size) interpolate(meters, pointDistanceMeters, values.map(Int::toDouble)).roundToInt() else null

    private fun interpolate(at: Double, xs: List<Int>, ys: List<Double>): Double {
        val next = xs.indexOfFirst { it >= at }
        if (next == -1) return ys.last()
        if (next == 0) return ys[0]
        val share = (at - xs[next - 1]) / (xs[next] - xs[next - 1])
        return ys[next - 1] + share * (ys[next] - ys[next - 1])
    }

    private companion object {
        const val BISECTIONS = 30
        const val PACE_HALF_WINDOW_METERS = 100.0
    }
}

/** Where the wearer stands against the shadow. Every delta is the wearer's figure minus the shadow's. */
data class ShadowStatus(
    /** Seconds ahead (positive) of the shadow at this distance, or behind it. */
    val leadSeconds: Int,
    /** Metres ahead of where the shadow is now, or behind it. */
    val leadMeters: Int,
    /** Positive is slower than the shadow; null without a speed. */
    val paceDeltaSecPerKm: Int?,
    val heartRateDeltaBpm: Int?,
    val powerDeltaWatts: Int?,
    val remainingMeters: Int,
    /** The wearer reached the end of the reference distance: the figures are the final ones. */
    val finished: Boolean,
)

/** The status at [progressMeters] after [activeSeconds] of the wearer's own time. */
fun shadowStatus(
    reference: ShadowReference,
    progressMeters: Double,
    activeSeconds: Long,
    speedMetresPerSecond: Double? = null,
    heartRateBpm: Int? = null,
    powerWatts: Double? = null,
): ShadowStatus {
    val progress = progressMeters.coerceIn(0.0, reference.distanceMeters.toDouble())
    val remaining = (reference.distanceMeters - progress).roundToInt()
    val pace = speedMetresPerSecond?.takeIf { it >= MIN_PACE_SPEED }?.let { 1000.0 / it }
    val shadowPace = reference.paceAt(progress)
    return ShadowStatus(
        leadSeconds = (reference.secondsAt(progress) - activeSeconds).roundToInt(),
        leadMeters = (progress - reference.metersAt(activeSeconds.toDouble())).roundToInt(),
        paceDeltaSecPerKm = if (pace != null && shadowPace != null) (pace - shadowPace).roundToInt() else null,
        heartRateDeltaBpm = heartRateBpm?.let { own -> reference.heartRateAt(progress)?.let { own - it } },
        powerDeltaWatts = powerWatts?.let { own -> reference.powerAt(progress)?.let { (own - it).roundToInt() } },
        remainingMeters = remaining,
        finished = remaining <= FINISH_METERS,
    )
}

/**
 * The running power of a workout in progress: [runningPowerWatts] on the grade of the last
 * [GRADE_HALF_WINDOW_METERS] times two, the estimate [buildShadowReference] makes for the earlier one.
 */
class LiveRunningPower(private val weightKg: Double) {
    private val track = ArrayDeque<Pair<Double, Double>>()

    /** W at [speedMetresPerSecond] after [distanceMeters] at [altitudeMeters]; the grade is flat without altitudes. */
    fun at(distanceMeters: Double, altitudeMeters: Double?, speedMetresPerSecond: Double): Double {
        if (altitudeMeters != null) {
            track.addLast(distanceMeters to altitudeMeters)
        }
        while (track.isNotEmpty() && distanceMeters - track.first().first > 2 * GRADE_HALF_WINDOW_METERS) track.removeFirst()
        val length = if (track.isEmpty()) 0.0 else track.last().first - track.first().first
        val grade = if (length >= GRADE_HALF_WINDOW_METERS) (track.last().second - track.first().second) / length else 0.0
        return runningPowerWatts(weightKg, speedMetresPerSecond, grade)
    }
}

/** Slower than this a pace is a stop, not a pace. */
private const val MIN_PACE_SPEED = 0.5

/** App heuristic: within this of the end the reference distance counts as done, as GPS distance is no finer. */
private const val FINISH_METERS = 10

/**
 * How far along the reference the wearer is, from the GPS track: a fix near the reference route gives the distance along
 * it (scaled to the reference's distance, as a thinned route is shorter than what was measured), so a longer line or a
 * GPS that adds metres does not fake a lead. Off the route, or without one, the wearer's own distance carries on from
 * the last match. The match looks only around where the wearer should be, so a loop or an out-and-back is not jumped.
 * The route carries no distances of its own: where the earlier workout moved while paused, the polyline spans that
 * stretch too, and the scaled positions drift by up to that much.
 * App heuristics: the tolerance and the window.
 */
class ShadowRouteMatcher(private val reference: ShadowReference) {
    private val count = min(reference.routeLatMicro.size, reference.routeLonMicro.size)
    private val latitudes = DoubleArray(count) { reference.routeLatMicro[it] / MICRO }
    private val longitudes = DoubleArray(count) { reference.routeLonMicro[it] / MICRO }
    private val along = DoubleArray(count).also { arc ->
        for (i in 1 until count) arc[i] = arc[i - 1] + haversineMeters(latitudes[i - 1], longitudes[i - 1], latitudes[i], longitudes[i])
    }
    /** Where a fix last lay on the route, and the wearer's own distance there: what a detour is searched from. */
    private var confirmed = 0.0
    private var ownAtConfirmed = 0.0

    /** Whether the last fix lay on the route. */
    var onRoute = false
        private set

    /** The metres along the reference at this fix, [ownDistanceMeters] being the wearer's own measured distance. */
    fun onFix(latitude: Double, longitude: Double, ownDistanceMeters: Double): Double {
        val travelled = (ownDistanceMeters - ownAtConfirmed).coerceAtLeast(0.0)
        val match = match(latitude, longitude, travelled)
        onRoute = match != null
        if (match != null) {
            confirmed = match
            ownAtConfirmed = ownDistanceMeters
        }
        return (match ?: (confirmed + travelled)).coerceIn(0.0, reference.distanceMeters.toDouble())
    }

    private fun match(latitude: Double, longitude: Double, travelled: Double): Double? {
        // After fixes off the route, the distance run since says nothing about the place along it.
        val expected = if (onRoute) confirmed + travelled else confirmed
        val length = if (count >= 2) along[count - 1] else 0.0
        if (length <= 0) return null
        val scale = reference.distanceMeters / length
        val from = confirmed - BACK_METERS
        val to = confirmed + travelled * AHEAD_FACTOR + AHEAD_METERS
        val metresPerDegreeLongitude = METRES_PER_DEGREE * cos(Math.toRadians(latitude))
        var best: Double? = null
        var bestScore = Double.MAX_VALUE
        for (i in 1 until count) {
            if (along[i] * scale < from || along[i - 1] * scale > to) continue
            val ax = (longitudes[i - 1] - longitude) * metresPerDegreeLongitude
            val ay = (latitudes[i - 1] - latitude) * METRES_PER_DEGREE
            val dx = (longitudes[i] - longitudes[i - 1]) * metresPerDegreeLongitude
            val dy = (latitudes[i] - latitudes[i - 1]) * METRES_PER_DEGREE
            val squared = dx * dx + dy * dy
            val t = if (squared == 0.0) 0.0 else (-(ax * dx + ay * dy) / squared).coerceIn(0.0, 1.0)
            val off = sqrt((ax + t * dx) * (ax + t * dx) + (ay + t * dy) * (ay + t * dy))
            if (off > TOLERANCE_METERS) continue
            val position = (along[i - 1] + t * (along[i] - along[i - 1])) * scale
            // A long segment reaches past the window: only a place inside it counts.
            if (position < from || position > to) continue
            // Where two parts of the route run side by side, the one the wearer can have reached wins.
            val score = off + abs(position - expected) * DISTANCE_WEIGHT
            if (score < bestScore) {
                bestScore = score
                best = position
            }
        }
        return best
    }

    private companion object {
        const val MICRO = 1_000_000.0
        const val METRES_PER_DEGREE = 111_195.0
        const val TOLERANCE_METERS = 40.0
        const val BACK_METERS = 100.0
        const val AHEAD_METERS = 200.0
        const val AHEAD_FACTOR = 1.5
        const val DISTANCE_WEIGHT = 0.2
    }
}

/** One fix of the earlier workout's route. */
data class ShadowTrackPoint(
    val epochMillis: Long,
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double? = null,
)

/**
 * The reference of an earlier workout from its [route]: the table has at most [maxPoints] points and the route at most
 * [maxRoutePoints], evenly spaced in distance. Time and distance inside [pauses] (epoch millis) are left out.
 * [distanceMeters] is the workout's recorded distance, which the route's is scaled to. The heart rate column needs a
 * reading near every point. With a [runningWeightKg] (a run) the power column is [runningPowerWatts] on the route's
 * grade, the estimate the watch makes for the wearer too. Null without a route to run against.
 */
fun buildShadowReference(
    route: List<ShadowTrackPoint>,
    pauses: List<LongRange> = emptyList(),
    heartRate: List<Pair<Long, Int>> = emptyList(),
    distanceMeters: Double? = null,
    runningWeightKg: Double? = null,
    maxPoints: Int = 200,
    maxRoutePoints: Int = 400,
): ShadowReference? {
    val track = activeTrack(route.sortedBy { it.epochMillis }, pauses)
    val measured = track.lastOrNull()?.meters ?: return null
    if (track.size < 2 || measured < MIN_REFERENCE_METERS) return null
    val total = distanceMeters?.takeIf { it >= MIN_REFERENCE_METERS } ?: measured
    val scale = total / measured
    val samples = sample(track, min(maxPoints, (measured / MIN_SPACING_METERS).toInt() + 1).coerceAtLeast(2))
    val table = samples.map { (it.meters * scale).roundToInt() to it.seconds.roundToInt() to it }
        .distinctBy { it.first.first }
    val distances = table.map { it.first.first }
    val beats = table.map { nearestBeat(heartRate.sortedBy { it.first }, it.second.epochMillis) }
    val power = runningWeightKg?.let { weight -> powerColumn(track, table.map { it.second.meters }, weight) }
    val thinned = sample(track, min(maxRoutePoints, track.size))
    return ShadowReference(
        distanceMeters = distances.last(),
        durationSeconds = table.last().first.second,
        pointDistanceMeters = distances,
        pointElapsedSeconds = table.map { it.first.second },
        pointHeartRateBpm = if (beats.all { it != null }) beats.filterNotNull() else emptyList(),
        pointPowerWatts = power.orEmpty(),
        routeLatMicro = thinned.map { (it.latitude * 1_000_000).roundToInt() },
        routeLonMicro = thinned.map { (it.longitude * 1_000_000).roundToInt() },
    ).takeIf { it.isUsable && it.durationSeconds > 0 }
}

private class ActivePoint(
    val epochMillis: Long,
    val meters: Double,
    val seconds: Double,
    val latitude: Double,
    val longitude: Double,
    val altitude: Double?,
)

private fun activeTrack(route: List<ShadowTrackPoint>, pauses: List<LongRange>): List<ActivePoint> {
    val track = ArrayList<ActivePoint>(route.size)
    var meters = 0.0
    var millis = 0L
    var previous: ShadowTrackPoint? = null
    for (point in route) {
        if (pauses.any { point.epochMillis in it }) continue
        previous?.let { before ->
            // A pause between the two fixes: neither its time nor the way walked in it counts.
            val paused = pauses.sumOf { max(0L, min(it.last, point.epochMillis) - max(it.first, before.epochMillis)) }
            if (paused == 0L) meters += haversineMeters(before.latitude, before.longitude, point.latitude, point.longitude)
            millis += (point.epochMillis - before.epochMillis - paused).coerceAtLeast(0)
        }
        previous = point
        track += ActivePoint(point.epochMillis, meters, millis / 1000.0, point.latitude, point.longitude, point.altitudeMeters)
    }
    return track
}

/** [count] points of [track], evenly spaced in distance, the first and the last among them. */
private fun sample(track: List<ActivePoint>, count: Int): List<ActivePoint> {
    val step = track.last().meters / (count - 1)
    var index = 0
    return List(count) { i ->
        while (index < track.lastIndex && track[index].meters < i * step) index++
        if (i == count - 1) track.last() else track[index]
    }
}

private fun nearestBeat(beats: List<Pair<Long, Int>>, at: Long): Int? {
    var low = beats.binarySearchBy(at) { it.first }
    if (low < 0) low = -low - 1
    return listOfNotNull(beats.getOrNull(low - 1), beats.getOrNull(low))
        .minByOrNull { abs(it.first - at) }?.takeIf { abs(it.first - at) <= HEART_RATE_REACH_MILLIS }?.second
}

/** The estimate [LiveRunningPower] makes, over the same stretch behind each of [at]. */
private fun powerColumn(track: List<ActivePoint>, at: List<Double>, weightKg: Double): List<Int>? {
    var previous: Int? = null
    val watts = at.map { meters ->
        val end = track.indexOfLast { it.meters <= meters }.coerceAtLeast(1)
        val start = track.indexOfFirst { it.meters >= meters - 2 * GRADE_HALF_WINDOW_METERS }.coerceIn(0, end - 1)
        val length = track[end].meters - track[start].meters
        val time = track[end].seconds - track[start].seconds
        if (length > 0 && time > 0) {
            // Only the altitudes [LiveRunningPower] would still hold here, however sparse the fixes.
            val high = track.filter { it.altitude != null && it.meters <= meters && meters - it.meters <= 2 * GRADE_HALF_WINDOW_METERS }
            val climbed = if (high.isEmpty()) 0.0 else high.last().meters - high.first().meters
            val grade = if (climbed >= GRADE_HALF_WINDOW_METERS) {
                (high.last().altitude!! - high.first().altitude!!) / climbed
            } else {
                0.0
            }
            previous = runningPowerWatts(weightKg, length / time, grade).roundToInt().coerceIn(0, MAX_POWER_WATTS)
        }
        previous
    }
    // A stretch without its own figure takes its neighbour's.
    val first = watts.firstNotNullOfOrNull { it } ?: return null
    return watts.map { it ?: first }
}

private const val MIN_REFERENCE_METERS = 100.0
private const val MIN_SPACING_METERS = 10.0
private const val HEART_RATE_REACH_MILLIS = 30_000L
private const val MAX_POWER_WATTS = 3000

/** Half the stretch a grade is read over: GPS and barometer altitudes are too noisy for a shorter one. App heuristic. */
const val GRADE_HALF_WINDOW_METERS = 100.0
