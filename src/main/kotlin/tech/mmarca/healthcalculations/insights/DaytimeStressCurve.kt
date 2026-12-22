package tech.mmarca.healthcalculations.insights

import java.time.Instant
import tech.mmarca.healthcalculations.model.HrvSample

/**
 * One point of a day's stress curve: a daytime window's [time] and how far its
 * mean NN interval (earlier versions: its rMSSD) lies from the daytime baseline, in percent. Negative is below the
 * baseline, the same sign as `PhysiologicalStressEstimate.hrvPercentFromBaseline`.
 */
data class DaytimeStressPoint(
    val time: Instant,
    val percentFromBaseline: Double,
)

/**
 * A day's still daytime windows as a curve over time: each window's rMSSD as a
 * percent from [daytimeBaselineRmssdMs] (`daytimeRmssdBaseline`), oldest first.
 * The windows are expected to be daytime, accelerometer-still ones; this
 * function does not check that. Prefer [daytimeMeanNnStressCurve]: rMSSD of a 60 s window is not a
 * valid stress feature. Windows with no positive rMSSD are left out,
 * and the curve is empty without a positive baseline. The values are not
 * smoothed.
 */
fun daytimeStressCurve(
    stillWindows: List<HrvSample>,
    daytimeBaselineRmssdMs: Double?,
): List<DaytimeStressPoint> {
    if (daytimeBaselineRmssdMs == null || !(daytimeBaselineRmssdMs > 0.0)) return emptyList()
    return stillWindows
        .filter { it.rmssdMs > 0.0 }
        .sortedBy { it.time }
        .map { DaytimeStressPoint(it.time, (it.rmssdMs - daytimeBaselineRmssdMs) / daytimeBaselineRmssdMs * 100.0) }
}

/**
 * A day's daytime windows as a curve of mean NN over time: each window's [HrvSample.meanNnMs] as a
 * percent from [daytimeBaselineMeanNnMs] (`daytimeMeanNnBaseline`), oldest first. Negative is a
 * faster heart than usual. Windows with no positive mean NN and windows that were
 * [HrvSample.moving] are left out; the curve is empty without a positive baseline. MeanNN, not
 * rMSSD, because 60 s rMSSD is not a valid stress feature (Castaldo et al. 2019,
 * doi:10.1186/s12911-019-0742-y). The values are not smoothed.
 */
fun daytimeMeanNnStressCurve(
    windows: List<HrvSample>,
    daytimeBaselineMeanNnMs: Double?,
): List<DaytimeStressPoint> {
    if (daytimeBaselineMeanNnMs == null || !(daytimeBaselineMeanNnMs > 0.0)) return emptyList()
    return windows
        .filter { (it.meanNnMs ?: 0.0) > 0.0 && !it.moving }
        .sortedBy { it.time }
        .map { DaytimeStressPoint(it.time, (it.meanNnMs!! - daytimeBaselineMeanNnMs) / daytimeBaselineMeanNnMs * 100.0) }
}
