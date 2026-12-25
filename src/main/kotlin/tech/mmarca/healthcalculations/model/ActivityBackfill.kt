package tech.mmarca.healthcalculations.model

import kotlin.math.roundToLong
import tech.mmarca.healthcalculations.geo.haversineMeters
import tech.mmarca.healthcalculations.insights.RouteElevation

fun ExerciseData.withRouteBackfilledMetrics(): ExerciseData {
    val metrics = activeRouteLegs().routeBackfillMetrics()

    return copy(
        totalDistanceMeters = totalDistanceMeters.backfilledBy(
            metrics.distanceMeters.takeIf { it >= MinBackfillDistanceMeters },
        ),
        elevationGainedMeters = elevationGainedMeters.backfilledBy(
            metrics.elevationGainMeters.takeIf { metrics.hasAltitudeData && it >= MinBackfillElevationMeters },
        ),
    )
}

/**
 * The route's length replaces the recorded distance, for apps that store an estimate
 * next to a GPS route. Without a readable route, the workout is unchanged.
 */
fun ExerciseData.withRouteDistance(): ExerciseData {
    val routeMeters = activeRouteLegs().sumOf { leg ->
        leg.zipWithNext { start, end -> start.distanceMetersTo(end) }.sum()
    }
    if (!routeMeters.isFinite() || routeMeters < MinBackfillDistanceMeters) return this
    return copy(totalDistanceMeters = routeMeters)
}

fun ExerciseData.withSampleBackfilledMetrics(
    heartRateSamples: List<HeartRateSample>,
    speedSamples: List<SpeedSample>,
    cadenceSamples: List<ActivityCadenceSample>,
): ExerciseData {
    val speedLegs = activeLegs(speedSamples.sortedBy { it.time }) { it.time }
    return copy(
        // A watch that records speed but no DistanceRecord still implies a distance.
        totalDistanceMeters = totalDistanceMeters.backfilledBy(
            speedLegs.sumOf { leg ->
                var distance = 0.0
                for (i in 1 until leg.size) distance += leg[i - 1].distanceTo(leg[i])
                distance
            },
        ),
        averageHeartRateBpm = averageHeartRateBpm.backfilledBy(
            heartRateSamples
                .mapNotNull { it.beatsPerMinute.takeIf { bpm -> bpm > 0L } }
                .averageLongOrNull()
                ?.roundToLong(),
        ),
        averageSpeedMetersPerSecond = averageSpeedMetersPerSecond.backfilledBy(
            speedLegs.flatten()
                .mapNotNull { it.metersPerSecond.takeIf { speed -> speed > 0.0 && speed.isFinite() } }
                .averageDoubleOrNull(),
        ),
        averageStepsCadenceRate = averageStepsCadenceRate.backfilledBy(
            cadenceSamples
                .filter { it.kind == ActivityCadenceKind.STEPS }
                .mapNotNull { it.rate.takeIf { rate -> rate > 0.0 && rate.isFinite() } }
                .averageDoubleOrNull(),
        ),
        averageCyclingCadenceRpm = averageCyclingCadenceRpm.backfilledBy(
            cadenceSamples
                .filter { it.kind == ActivityCadenceKind.CYCLING }
                .mapNotNull { it.rate.takeIf { rate -> rate > 0.0 && rate.isFinite() } }
                .averageDoubleOrNull(),
        ),
    )
}

private data class RouteBackfillMetrics(
    val distanceMeters: Double = 0.0,
    val elevationGainMeters: Double = 0.0,
    val altitudePairCount: Int = 0,
) {
    val hasAltitudeData: Boolean get() = altitudePairCount > 0
}

private fun ExerciseData.activeRouteLegs(): List<List<ExerciseRoutePoint>> {
    if (route.status != ExerciseRouteStatus.DATA) return emptyList()
    return activeLegs(route.points.sortedBy { it.time }) { it.time }
}

private fun List<List<ExerciseRoutePoint>>.routeBackfillMetrics(): RouteBackfillMetrics {
    var distanceMeters = 0.0
    var altitudePairCount = 0

    for (leg in this) {
        for (i in 1 until leg.size) {
            val start = leg[i - 1]
            val end = leg[i]
            distanceMeters += start.distanceMetersTo(end)
            if (start.altitudeMeters != null && end.altitudeMeters != null) altitudePairCount++
        }
    }

    // Through the smoothing filter, as a live recording is; raw rises bank GPS noise.
    val elevationGainMeters = RouteElevation.legsElevationGain(this)

    return RouteBackfillMetrics(
        distanceMeters = distanceMeters.takeIf { it.isFinite() } ?: 0.0,
        elevationGainMeters = elevationGainMeters.takeIf { it.isFinite() } ?: 0.0,
        altitudePairCount = altitudePairCount,
    )
}

private fun ExerciseRoutePoint.distanceMetersTo(other: ExerciseRoutePoint): Double =
    haversineMeters(latitude, longitude, other.latitude, other.longitude)

/** Trapezoidal integration between consecutive samples in the same active leg. */
internal fun SpeedSample.distanceTo(next: SpeedSample): Double {
    val seconds = java.time.Duration.between(time, next.time).toNanos() / 1_000_000_000.0
    val v0 = metersPerSecond.coerceAtLeast(0.0)
    val v1 = next.metersPerSecond.coerceAtLeast(0.0)
    return if (seconds > 0 && v0.isFinite() && v1.isFinite()) (v0 + v1) / 2.0 * seconds else 0.0
}

private fun Double?.backfilledBy(value: Double?): Double? =
    if (isMissingMetric() && value != null && value > 0.0 && value.isFinite()) value else this

private fun Long?.backfilledBy(value: Long?): Long? =
    if ((this == null || this <= 0L) && value != null && value > 0L) value else this

private fun Double?.isMissingMetric(): Boolean =
    this == null || this <= 0.0 || !isFinite()

private fun List<Long>.averageLongOrNull(): Double? =
    takeIf { it.isNotEmpty() }?.map { it.toDouble() }?.average()

private fun List<Double>.averageDoubleOrNull(): Double? =
    takeIf { it.isNotEmpty() }?.average()

private const val MinBackfillDistanceMeters = 1.0
private const val MinBackfillElevationMeters = 1.0
