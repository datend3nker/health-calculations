package tech.mmarca.healthcalculations.insights

import java.time.Instant
import tech.mmarca.healthcalculations.model.HrvSample

/**
 * One point of a day's stress curve: a daytime window's [time] and how far its
 * rMSSD lies from the daytime baseline, in percent. Negative is below the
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
 * function does not check that. Windows with no positive rMSSD are left out,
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
